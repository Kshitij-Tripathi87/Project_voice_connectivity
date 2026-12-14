package vanessa.app.provider

/**
 * Provider-neutral inference contracts (Day 3, P2/P3).
 *
 * Pure JVM types so routing/quota behavior is unit-testable without Android
 * or a network. Nothing here carries credentials: provider keys stay on the
 * paired PC (see the Go `chat` gateway op) and never enter the APK, prompts,
 * traces, or logs.
 *
 * Quota policy (free-tier only):
 * - Unknown/unconfirmed quota is ineligible.
 * - The 20% reserve is protected: planned use stops at 80% of a confirmed
 *   allocation.
 * - No paid fallback, silent top-up, or key/account rotation to evade quotas.
 * - Exception: a provider hosted behind the paired-PC gateway delegates
 *   quota authority to the PC, which enforces the identical rules with the
 *   account's confirmed snapshot before spending. The phone router still
 *   enforces consent/capability/language/health for such providers.
 */

enum class Capability { CHAT, STT, TTS }

/** Cooperative cancellation for a turn; checked before/after provider calls. */
class CancellationToken {
    @Volatile var isCancelled: Boolean = false
        private set

    fun cancel() {
        isCancelled = true
    }
}

data class ChatMessage(val role: String, val content: String) {
    init {
        require(role in ROLES) { "unsupported chat role: $role" }
        require(content.length <= MAX_CONTENT_CHARS) { "chat message too large" }
    }

    companion object {
        val ROLES = setOf("system", "user", "assistant")
        const val MAX_CONTENT_CHARS = 8_000
    }
}

data class ChatRequest(
    val requestId: String,
    val turnId: String,
    val traceId: String,
    val capability: Capability = Capability.CHAT,
    val language: String = "en-IN",
    val messages: List<ChatMessage>,
    val maxOutputTokens: Int = 512,
    /** Epoch milliseconds; work starting after this deadline is rejected. */
    val deadlineEpochMillis: Long,
    /** Explicit user consent for sending request text to a cloud provider (via the PC gateway). */
    val cloudTextConsent: Boolean,
    /** Calling agent identity, e.g. "general_assistant"; sent to the PC gateway for audit. */
    val agentId: String = "general_assistant",
) {
    init {
        validate()
    }

    fun validate() {
        require(requestId.isNotBlank()) { "requestId required" }
        require(turnId.isNotBlank()) { "turnId required" }
        require(traceId.isNotBlank()) { "traceId required" }
        require(LANGUAGE_REGEX.matches(language)) { "unsupported language tag: $language" }
        require(messages.isNotEmpty()) { "at least one message required" }
        require(messages.size <= MAX_MESSAGES) { "too many messages" }
        require(messages.sumOf { it.content.length } <= MAX_TOTAL_CHARS) { "prompt too large" }
        require(maxOutputTokens in 1..MAX_OUTPUT_TOKENS) { "maxOutputTokens out of bounds" }
        require(deadlineEpochMillis > 0) { "deadline required" }
    }

    /** Conservative token estimate used for quota planning. */
    fun estimatedTokens(): Long =
        maxOutputTokens.toLong() + messages.sumOf { (it.content.length / 4 + 1).toLong() }

    companion object {
        const val MAX_MESSAGES = 20
        const val MAX_TOTAL_CHARS = 32_000
        const val MAX_OUTPUT_TOKENS = 2_048
        val LANGUAGE_REGEX = Regex("""[a-z]{2,3}(-[A-Z]{2})?""")
    }
}

data class TokenUsage(val promptTokens: Long?, val completionTokens: Long?) {
    val totalTokens: Long? = if (promptTokens == null && completionTokens == null) null
        else (promptTokens ?: 0L) + (completionTokens ?: 0L)
}

data class ChatResponse(
    val content: String,
    val providerId: String,
    val modelId: String,
    val usage: TokenUsage? = null,
    val finishReason: String? = null,
)

/** STT/TTS contract shapes (typed fallback for speech stays in the voice layer). */
data class Transcript(
    val text: String,
    val isFinal: Boolean,
    val language: String,
    val confidence: Double? = null,
) {
    init {
        require(text.length <= ChatMessage.MAX_CONTENT_CHARS) { "transcript too large" }
        require(confidence == null || confidence in 0.0..1.0) { "confidence out of range" }
    }
}

enum class ProviderFailure { TIMEOUT, UNAVAILABLE, RATE_LIMITED, CANCELLED, REJECTED }

class ProviderException(val failure: ProviderFailure, message: String) : Exception(message)

enum class ProviderKind { LOCAL, PC_GATEWAY, CLOUD_DIRECT }

enum class QuotaAuthority { ROUTER, PC_GATEWAY }

/** Static capability manifest for one provider/product/model. No secrets. */
data class ProviderManifest(
    val providerId: String,
    /** Salted/hash account identifier for quota accounting; never a credential. */
    val accountIdHash: String? = null,
    val product: String,
    val modelId: String,
    val kind: ProviderKind,
    val capabilities: Set<Capability>,
    val languages: Set<String>,
    val quotaAuthority: QuotaAuthority = QuotaAuthority.ROUTER,
    /** True when using this provider would require a paid plan. Always rejected by the router. */
    val requiresPaidAccess: Boolean = false,
)

/** Provider-neutral adapter. Implementations must honor deadline + cancellation. */
interface ChatProvider {
    val manifest: ProviderManifest
    fun complete(request: ChatRequest, token: CancellationToken): ChatResponse
}

enum class QuotaSource { CONFIRMED_ACCOUNT, UNKNOWN, ESTIMATED }

/**
 * Quota snapshot for one account+product+model allocation. `allowanceTokens`
 * is null whenever the allocation is not confirmed for this exact account.
 */
data class QuotaSnapshot(
    val providerId: String,
    val accountIdHash: String?,
    val product: String,
    val modelId: String,
    val allowanceTokens: Long?,
    val usedTokens: Long,
    val period: String,
    val observedAtEpochMillis: Long,
    val source: QuotaSource,
) {
    init {
        require(usedTokens >= 0) { "usedTokens must be >= 0" }
        require(allowanceTokens == null || allowanceTokens > 0) { "allowanceTokens must be > 0" }
    }

    fun isConfirmed(): Boolean =
        source == QuotaSource.CONFIRMED_ACCOUNT && allowanceTokens != null && allowanceTokens > 0

    fun remainingTokens(): Long? = allowanceTokens?.let { it - usedTokens }

    /** Planned-use ceiling: 80% of allowance; the top 20% is a protected reserve. */
    fun usableCeiling(): Long? = allowanceTokens?.let { it - it / 5 }
}

// --- Health / circuit breaker ------------------------------------------------

enum class HealthState { HEALTHY, DEGRADED, CIRCUIT_OPEN }

data class ProviderHealth(
    val providerId: String,
    val state: HealthState,
    val consecutiveFailures: Int,
    val circuitOpenUntilEpochMillis: Long? = null,
    val lastSuccessEpochMillis: Long? = null,
    val lastFailureEpochMillis: Long? = null,
) {
    fun isCircuitOpen(nowEpochMillis: Long): Boolean =
        state == HealthState.CIRCUIT_OPEN && (circuitOpenUntilEpochMillis ?: 0L) > nowEpochMillis

    companion object {
        fun healthy(providerId: String) = ProviderHealth(providerId, HealthState.HEALTHY, 0)
    }
}

class CircuitBreaker(
    private val providerId: String,
    private val clockMillis: () -> Long,
    private val failureThreshold: Int = 3,
    private val cooldownMillis: Long = 60_000,
) {
    private var consecutiveFailures = 0
    private var openUntil: Long? = null
    private var lastSuccess: Long? = null
    private var lastFailure: Long? = null

    @Synchronized
    fun health(): ProviderHealth {
        val now = clockMillis()
        val open = openUntil != null && openUntil!! > now
        return ProviderHealth(
            providerId = providerId,
            state = if (open) HealthState.CIRCUIT_OPEN
                else if (consecutiveFailures > 0) HealthState.DEGRADED else HealthState.HEALTHY,
            consecutiveFailures = consecutiveFailures,
            circuitOpenUntilEpochMillis = if (open) openUntil else null,
            lastSuccessEpochMillis = lastSuccess,
            lastFailureEpochMillis = lastFailure,
        )
    }

    @Synchronized
    fun recordSuccess() {
        consecutiveFailures = 0
        openUntil = null
        lastSuccess = clockMillis()
    }

    @Synchronized
    fun recordFailure() {
        consecutiveFailures++
        lastFailure = clockMillis()
        if (consecutiveFailures >= failureThreshold) {
            openUntil = clockMillis() + cooldownMillis
        }
    }
}

// --- Quota ledger --------------------------------------------------------------

/**
 * In-memory quota ledger keyed by provider+account+product+model+period.
 * Usage is only recorded against a confirmed snapshot; recording against an
 * unknown allocation fails loudly instead of inventing numbers.
 */
class QuotaLedger {
    private val snapshots = mutableMapOf<String, QuotaSnapshot>()

    private fun key(s: QuotaSnapshot): String =
        listOf(s.providerId, s.accountIdHash ?: "", s.product, s.modelId, s.period).joinToString("|")

    @Synchronized
    fun record(snapshot: QuotaSnapshot) {
        snapshots[key(snapshot)] = snapshot
    }

    @Synchronized
    fun snapshot(providerId: String, product: String, modelId: String, period: String): QuotaSnapshot? =
        snapshots.values.firstOrNull {
            it.providerId == providerId && it.product == product && it.modelId == modelId && it.period == period
        }

    @Synchronized
    fun recordUsage(providerId: String, product: String, modelId: String, period: String, tokens: Long) {
        require(tokens >= 0) { "usage tokens must be >= 0" }
        val current = snapshot(providerId, product, modelId, period)
            ?: throw IllegalStateException("no quota snapshot for $providerId/$product/$modelId; refusing to guess")
        require(current.isConfirmed()) { "quota for $providerId/$product/$modelId is not confirmed; refusing to record" }
        snapshots[key(current)] = current.copy(usedTokens = current.usedTokens + tokens)
    }
}

// --- Router --------------------------------------------------------------------

enum class RejectReason {
    NO_CONSENT,
    NO_CAPABILITY,
    UNSUPPORTED_LANGUAGE,
    QUOTA_UNKNOWN,
    RESERVE_PROTECTED,
    CIRCUIT_OPEN,
    PAID_ACCESS_REQUIRED,
    DEADLINE_EXCEEDED,
    CANCELLED,
}

sealed class RoutingOutcome {
    data class Selected(val manifest: ProviderManifest, val quota: QuotaSnapshot?) : RoutingOutcome()
    data class Rejected(val reasons: Map<String, RejectReason>) : RoutingOutcome()
}

/**
 * Deterministic quota-aware router. Filters by capability, language,
 * consent, health/circuit, paid-access and (for router-authoritative
 * providers) confirmed quota with the 20% reserve. Ranking is
 * deterministic: highest remaining fraction first, then providerId.
 * There is no paid fallback path in this class.
 */
class ProviderRouter(
    private val manifests: List<ProviderManifest>,
    private val quotaProvider: (ProviderManifest) -> QuotaSnapshot?,
    private val healthProvider: (String) -> ProviderHealth,
    private val clockMillis: () -> Long,
) {
    fun route(request: ChatRequest, token: CancellationToken): RoutingOutcome {
        val now = clockMillis()
        val terminal: RejectReason? = when {
            token.isCancelled -> RejectReason.CANCELLED
            now > request.deadlineEpochMillis -> RejectReason.DEADLINE_EXCEEDED
            else -> null
        }
        if (terminal != null) {
            return RoutingOutcome.Rejected(manifests.associate { it.providerId to terminal })
        }

        val reasons = LinkedHashMap<String, RejectReason>()
        val eligible = mutableListOf<Pair<ProviderManifest, QuotaSnapshot?>>()
        for (manifest in manifests) {
            val reason = rejectionFor(manifest, request, now)
            if (reason != null) {
                reasons[manifest.providerId] = reason
            } else {
                eligible += manifest to quotaProvider(manifest)
            }
        }
        if (eligible.isEmpty()) return RoutingOutcome.Rejected(reasons)

        val ranked = eligible.sortedWith(
            compareByDescending<Pair<ProviderManifest, QuotaSnapshot?>> { (m, q) ->
                remainingFraction(m, q)
            }.thenBy { it.first.providerId },
        )
        val (winner, quota) = ranked.first()
        return RoutingOutcome.Selected(winner, quota)
    }

    private fun remainingFraction(manifest: ProviderManifest, quota: QuotaSnapshot?): Double {
        if (manifest.quotaAuthority == QuotaAuthority.PC_GATEWAY) return 0.5
        val allowance = quota?.allowanceTokens ?: return 0.0
        if (allowance <= 0) return 0.0
        return (allowance - quota.usedTokens).toDouble() / allowance.toDouble()
    }

    private fun rejectionFor(manifest: ProviderManifest, request: ChatRequest, now: Long): RejectReason? {
        if (manifest.requiresPaidAccess) return RejectReason.PAID_ACCESS_REQUIRED
        if (request.capability !in manifest.capabilities) return RejectReason.NO_CAPABILITY
        if (!supportsLanguage(manifest, request.language)) return RejectReason.UNSUPPORTED_LANGUAGE
        if (manifest.kind != ProviderKind.LOCAL && !request.cloudTextConsent) return RejectReason.NO_CONSENT
        if (healthProvider(manifest.providerId).isCircuitOpen(now)) return RejectReason.CIRCUIT_OPEN
        if (manifest.quotaAuthority == QuotaAuthority.ROUTER) {
            val quota = quotaProvider(manifest) ?: return RejectReason.QUOTA_UNKNOWN
            if (!quota.isConfirmed()) return RejectReason.QUOTA_UNKNOWN
            val ceiling = quota.usableCeiling() ?: return RejectReason.QUOTA_UNKNOWN
            if (quota.usedTokens + request.estimatedTokens() > ceiling) return RejectReason.RESERVE_PROTECTED
        }
        return null
    }

    private fun supportsLanguage(manifest: ProviderManifest, language: String): Boolean {
        if (language in manifest.languages) return true
        val base = language.substringBefore('-')
        return manifest.languages.any { it.substringBefore('-') == base }
    }
}

/**
 * Executes a routed request against the selected provider, feeding the
 * circuit breaker and (for router-authoritative quotas) the ledger.
 * A lost/cancelled attempt is never silently retried here — callers decide.
 */
class RoutedChatExecutor(
    private val router: ProviderRouter,
    private val providers: Map<String, ChatProvider>,
    private val ledger: QuotaLedger?,
    private val breakers: Map<String, CircuitBreaker>,
    private val quotaPeriod: String,
) {
    fun execute(request: ChatRequest, token: CancellationToken): ChatResponse {
        val selected = when (val outcome = router.route(request, token)) {
            is RoutingOutcome.Selected -> outcome
            is RoutingOutcome.Rejected -> throw ProviderException(
                ProviderFailure.REJECTED,
                "no eligible provider: ${outcome.reasons.entries.joinToString(", ") { "${it.key}=${it.value}" }}",
            )
        }
        val provider = providers[selected.manifest.providerId]
            ?: throw ProviderException(ProviderFailure.UNAVAILABLE, "selected provider not wired: ${selected.manifest.providerId}")
        if (token.isCancelled) throw ProviderException(ProviderFailure.CANCELLED, "cancelled before provider call")
        return try {
            val response = provider.complete(request, token)
            if (token.isCancelled) throw ProviderException(ProviderFailure.CANCELLED, "cancelled during provider call")
            breakers[selected.manifest.providerId]?.recordSuccess()
            val used = response.usage?.totalTokens ?: request.estimatedTokens()
            if (selected.manifest.quotaAuthority == QuotaAuthority.ROUTER && ledger != null) {
                ledger.recordUsage(
                    selected.manifest.providerId, selected.manifest.product,
                    selected.manifest.modelId, quotaPeriod, used,
                )
            }
            response
        } catch (e: ProviderException) {
            breakers[selected.manifest.providerId]?.recordFailure()
            throw e
        } catch (e: Exception) {
            breakers[selected.manifest.providerId]?.recordFailure()
            throw ProviderException(ProviderFailure.UNAVAILABLE, e.message ?: "provider failed")
        }
    }
}
