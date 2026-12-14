package vanessa.app.provider

/**
 * PC inference gateway client (Day 3, P4).
 *
 * The phone never holds provider credentials. It sends a fixed, narrow
 * "chat" request over the already-authenticated TLS frame channel to the
 * paired PC, which resolves the credential locally, enforces consent,
 * budgets and the 20% quota reserve, and returns only a normalized result.
 *
 * The request carries no URL, credential, or authority field: the PC
 * derives everything from its own registered configuration.
 */

/** Registered provider/model pair the PC is expected to know. */
data class PcInferenceTarget(val providerId: String, val modelId: String)

/** The one operation this link exposes. There is no generic proxy. */
interface PcInferenceLink {
    /** Sends one bounded chat request and returns the PC's normalized response. */
    fun chat(request: ChatRequest, target: PcInferenceTarget): ChatResponse
}

/** Wire field names shared by the phone and the PC gateway (strict schema). */
object PcInferenceWire {
    const val OP = "chat"
    const val MIN_DEADLINE_MS = 100L
    const val MAX_DEADLINE_MS = 120_000L

    /**
     * Exact request body the PC validates against its own registry. No
     * secret, URL, or authority field exists in this schema.
     */
    fun requestBody(request: ChatRequest, target: PcInferenceTarget, nowMillis: Long): Map<String, Any> {
        val remaining = request.deadlineEpochMillis - nowMillis
        require(remaining in MIN_DEADLINE_MS..MAX_DEADLINE_MS) {
            "deadline must be ${MIN_DEADLINE_MS}..${MAX_DEADLINE_MS} ms away (was $remaining)"
        }
        return linkedMapOf(
            "request_id" to request.requestId,
            "conversation_id" to request.turnId,
            "agent_id" to request.agentId,
            "provider_id" to target.providerId,
            "model_id" to target.modelId,
            "messages" to request.messages.map { mapOf("role" to it.role, "content" to it.content) },
            "max_output_tokens" to request.maxOutputTokens,
            "deadline_ms" to remaining,
            "cloud_text_consent" to request.cloudTextConsent,
        )
    }

    /** Strictly parses the PC response; unknown or missing fields fail closed. */
    fun parseResponse(body: Map<*, *>): ChatResponse {
        val allowed = setOf(
            "content", "provider_id", "model_id", "prompt_tokens", "completion_tokens", "finish_reason",
        )
        val unknown = body.keys.filterIsInstance<String>().toSet() - allowed
        require(unknown.isEmpty()) { "PC response has unknown fields: $unknown" }
        val content = body["content"] as? String ?: throw IllegalArgumentException("PC response missing content")
        require(content.length <= ChatMessage.MAX_CONTENT_CHARS) { "PC response content too large" }
        val providerId = body["provider_id"] as? String ?: throw IllegalArgumentException("missing provider_id")
        val modelId = body["model_id"] as? String ?: throw IllegalArgumentException("missing model_id")
        val prompt = (body["prompt_tokens"] as? Number)?.toLong()
        val completion = (body["completion_tokens"] as? Number)?.toLong()
        require((prompt ?: 0L) >= 0 && (completion ?: 0L) >= 0) { "negative usage" }
        return ChatResponse(
            content = content,
            providerId = providerId,
            modelId = modelId,
            usage = if (prompt == null && completion == null) null else TokenUsage(prompt, completion),
            finishReason = body["finish_reason"] as? String,
        )
    }
}

/**
 * [ChatProvider] backed by the PC gateway. Quota authority is the PC
 * ([QuotaAuthority.PC_GATEWAY]); this adapter still refuses to run without
 * explicit cloud-text consent and an unexpired deadline, mirroring the
 * router's rules so a misconfigured caller cannot bypass them.
 */
class PcGatewayChatProvider(
    private val link: PcInferenceLink,
    override val manifest: ProviderManifest,
    private val target: PcInferenceTarget = PcInferenceTarget(manifest.providerId, manifest.modelId),
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
) : ChatProvider {

    init {
        require(manifest.kind == ProviderKind.PC_GATEWAY) { "PcGatewayChatProvider requires a PC_GATEWAY manifest" }
        require(manifest.quotaAuthority == QuotaAuthority.PC_GATEWAY) { "PC gateway owns quota authority" }
    }

    override fun complete(request: ChatRequest, token: CancellationToken): ChatResponse {
        request.validate()
        if (token.isCancelled) throw ProviderException(ProviderFailure.CANCELLED, "cancelled before PC call")
        if (!request.cloudTextConsent) {
            throw ProviderException(ProviderFailure.REJECTED, "cloud text consent is required")
        }
        if (clockMillis() > request.deadlineEpochMillis) {
            throw ProviderException(ProviderFailure.TIMEOUT, "deadline already passed")
        }
        val response = try {
            link.chat(request, target)
        } catch (e: IllegalArgumentException) {
            throw ProviderException(ProviderFailure.REJECTED, e.message ?: "PC rejected the request")
        } catch (e: java.net.SocketTimeoutException) {
            throw ProviderException(ProviderFailure.TIMEOUT, "PC gateway timed out")
        } catch (e: java.io.IOException) {
            throw ProviderException(ProviderFailure.UNAVAILABLE, e.message ?: "PC gateway unreachable")
        }
        if (token.isCancelled) throw ProviderException(ProviderFailure.CANCELLED, "cancelled during PC call")
        return response
    }
}
