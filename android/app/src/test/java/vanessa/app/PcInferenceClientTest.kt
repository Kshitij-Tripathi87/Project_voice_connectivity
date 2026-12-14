package vanessa.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import vanessa.app.provider.CancellationToken
import vanessa.app.provider.Capability
import vanessa.app.provider.ChatMessage
import vanessa.app.provider.ChatRequest
import vanessa.app.provider.ChatResponse
import vanessa.app.provider.PcGatewayChatProvider
import vanessa.app.provider.PcInferenceLink
import vanessa.app.provider.PcInferenceTarget
import vanessa.app.provider.PcInferenceWire
import vanessa.app.provider.ProviderException
import vanessa.app.provider.ProviderFailure
import vanessa.app.provider.ProviderKind
import vanessa.app.provider.ProviderManifest
import vanessa.app.provider.QuotaAuthority
import vanessa.app.provider.TokenUsage

class PcInferenceClientTest {

    private val now = 1_700_000_000_000L

    private fun manifest() = ProviderManifest(
        providerId = "pc-provider", product = "chat", modelId = "pc-model",
        kind = ProviderKind.PC_GATEWAY, capabilities = setOf(Capability.CHAT),
        languages = setOf("en-IN"), quotaAuthority = QuotaAuthority.PC_GATEWAY,
    )

    private fun request(
        consent: Boolean = true,
        deadline: Long = now + 30_000,
        agentId: String = "general_assistant",
    ) = ChatRequest(
        requestId = "r1", turnId = "t1", traceId = "tr1",
        messages = listOf(ChatMessage("user", "hello")),
        maxOutputTokens = 50, deadlineEpochMillis = deadline,
        cloudTextConsent = consent, agentId = agentId,
    )

    private class FakeLink(
        var response: ChatResponse? = ChatResponse("hi", "pc-provider", "pc-model", TokenUsage(3, 2)),
        var error: Exception? = null,
    ) : PcInferenceLink {
        var lastRequest: ChatRequest? = null
        var lastTarget: PcInferenceTarget? = null
        override fun chat(request: ChatRequest, target: PcInferenceTarget): ChatResponse {
            lastRequest = request
            lastTarget = target
            error?.let { throw it }
            return response!!
        }
    }

    @Test
    fun requestBodyHasNoSecretOrUrlFields() {
        val body = PcInferenceWire.requestBody(request(), PcInferenceTarget("pc-provider", "pc-model"), now)
        assertEquals(
            setOf(
                "request_id", "conversation_id", "agent_id", "provider_id", "model_id",
                "messages", "max_output_tokens", "deadline_ms", "cloud_text_consent",
            ),
            body.keys,
        )
        assertEquals(30_000L, body["deadline_ms"])
        assertEquals("general_assistant", body["agent_id"])
    }

    @Test
    fun requestBodyRejectsBadDeadline() {
        for (deadline in listOf(now - 1, now + 50, now + PcInferenceWire.MAX_DEADLINE_MS + 1)) {
            try {
                PcInferenceWire.requestBody(request(deadline = deadline), PcInferenceTarget("p", "m"), now)
                fail("deadline $deadline should be rejected")
            } catch (expected: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun responseParsingIsStrict() {
        val ok = PcInferenceWire.parseResponse(
            mapOf(
                "content" to "hello", "provider_id" to "p", "model_id" to "m",
                "prompt_tokens" to 3, "completion_tokens" to 2, "finish_reason" to "stop",
            ),
        )
        assertEquals("hello", ok.content)
        assertEquals(5L, ok.usage!!.totalTokens)

        for (bad in listOf(
            mapOf("provider_id" to "p", "model_id" to "m"), // missing content
            mapOf("content" to "x", "model_id" to "m"), // missing provider
            mapOf("content" to "x", "provider_id" to "p", "model_id" to "m", "api_key" to "sk"), // unknown field
            mapOf("content" to "x", "provider_id" to "p", "model_id" to "m", "prompt_tokens" to -1), // negative
        )) {
            try {
                PcInferenceWire.parseResponse(bad)
                fail("$bad should be rejected")
            } catch (expected: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun providerForwardsBoundedRequest() {
        val link = FakeLink()
        val provider = PcGatewayChatProvider(link, manifest(), clockMillis = { now })
        val response = provider.complete(request(), CancellationToken())
        assertEquals("hi", response.content)
        assertEquals(PcInferenceTarget("pc-provider", "pc-model"), link.lastTarget)
        assertEquals("t1", link.lastRequest!!.turnId)
    }

    @Test
    fun providerRefusesWithoutConsentDeadlineOrOnCancel() {
        val link = FakeLink()
        val provider = PcGatewayChatProvider(link, manifest(), clockMillis = { now })

        for ((req, token, expected) in listOf(
            Triple(request(consent = false), CancellationToken(), ProviderFailure.REJECTED),
            Triple(request(deadline = now - 1), CancellationToken(), ProviderFailure.TIMEOUT),
            Triple(request(), CancellationToken().also { it.cancel() }, ProviderFailure.CANCELLED),
        )) {
            try {
                provider.complete(req, token)
                fail("expected $expected")
            } catch (e: ProviderException) {
                assertEquals(expected, e.failure)
            }
        }
        assertTrue("no call should have reached the link", link.lastRequest == null)
    }

    @Test
    fun transportFailuresBecomeTypedProviderFailures() {
        val timeout = PcGatewayChatProvider(
            FakeLink(error = java.net.SocketTimeoutException("slow")), manifest(), clockMillis = { now },
        )
        try {
            timeout.complete(request(), CancellationToken())
            fail("expected timeout")
        } catch (e: ProviderException) {
            assertEquals(ProviderFailure.TIMEOUT, e.failure)
        }

        val down = PcGatewayChatProvider(FakeLink(error = java.io.IOException("unreachable")), manifest(), clockMillis = { now })
        try {
            down.complete(request(), CancellationToken())
            fail("expected unavailable")
        } catch (e: ProviderException) {
            assertEquals(ProviderFailure.UNAVAILABLE, e.failure)
        }
    }
}
