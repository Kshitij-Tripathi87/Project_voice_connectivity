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
import vanessa.app.provider.ChatProvider
import vanessa.app.provider.CircuitBreaker
import vanessa.app.provider.HealthState
import vanessa.app.provider.ProviderException
import vanessa.app.provider.ProviderFailure
import vanessa.app.provider.ProviderHealth
import vanessa.app.provider.ProviderKind
import vanessa.app.provider.ProviderManifest
import vanessa.app.provider.ProviderRouter
import vanessa.app.provider.QuotaAuthority
import vanessa.app.provider.QuotaLedger
import vanessa.app.provider.QuotaSnapshot
import vanessa.app.provider.QuotaSource
import vanessa.app.provider.RejectReason
import vanessa.app.provider.RoutedChatExecutor
import vanessa.app.provider.RoutingOutcome
import vanessa.app.provider.TokenUsage

class ProviderRouterTest {

    private val now = 1_700_000_000_000L

    private fun manifest(
        id: String,
        kind: ProviderKind = ProviderKind.CLOUD_DIRECT,
        capabilities: Set<Capability> = setOf(Capability.CHAT),
        languages: Set<String> = setOf("en-IN"),
        paid: Boolean = false,
        quotaAuthority: QuotaAuthority = QuotaAuthority.ROUTER,
    ) = ProviderManifest(
        providerId = id, product = "chat", modelId = "m1", kind = kind,
        capabilities = capabilities, languages = languages,
        requiresPaidAccess = paid, quotaAuthority = quotaAuthority,
    )

    private fun quota(
        providerId: String,
        allowance: Long? = 1000,
        used: Long = 0,
        source: QuotaSource = QuotaSource.CONFIRMED_ACCOUNT,
    ) = QuotaSnapshot(providerId, "acct-hash", "chat", "m1", allowance, used, "2026-12", now, source)

    private fun request(
        consent: Boolean = true,
        language: String = "en-IN",
        maxTokens: Int = 100,
        deadline: Long = now + 30_000,
    ) = ChatRequest(
        requestId = "r1", turnId = "t1", traceId = "tr1", language = language,
        messages = listOf(ChatMessage("user", "hello")), maxOutputTokens = maxTokens,
        deadlineEpochMillis = deadline, cloudTextConsent = consent,
    )

    private fun router(
        manifests: List<ProviderManifest>,
        quotas: Map<String, QuotaSnapshot?>,
        health: Map<String, ProviderHealth> = emptyMap(),
    ) = ProviderRouter(manifests, { quotas[it.providerId] }, { id -> health[id] ?: ProviderHealth.healthy(id) }) { now }

    private fun rejected(outcome: RoutingOutcome, provider: String): RejectReason {
        assertTrue("expected Rejected, got $outcome", outcome is RoutingOutcome.Rejected)
        return (outcome as RoutingOutcome.Rejected).reasons.getValue(provider)
    }

    @Test
    fun confirmedQuotaWithinReserveIsSelected() {
        val m = manifest("p1")
        val outcome = router(listOf(m), mapOf("p1" to quota("p1", used = 0))).route(request(), CancellationToken())
        assertTrue(outcome is RoutingOutcome.Selected)
        assertEquals("p1", (outcome as RoutingOutcome.Selected).manifest.providerId)
    }

    @Test
    fun unknownQuotaIsRejected() {
        val m = manifest("p1")
        val unknown = router(listOf(m), mapOf("p1" to quota("p1", allowance = null, source = QuotaSource.UNKNOWN)))
            .route(request(), CancellationToken())
        assertEquals(RejectReason.QUOTA_UNKNOWN, rejected(unknown, "p1"))

        val missing = router(listOf(m), mapOf("p1" to null)).route(request(), CancellationToken())
        assertEquals(RejectReason.QUOTA_UNKNOWN, rejected(missing, "p1"))

        val estimatedOnly = router(
            listOf(m), mapOf("p1" to quota("p1", source = QuotaSource.ESTIMATED)),
        ).route(request(), CancellationToken())
        assertEquals(RejectReason.QUOTA_UNKNOWN, rejected(estimatedOnly, "p1"))
    }

    @Test
    fun reserveBoundaryIsProtected() {
        val m = manifest("p1")
        // Allowance 1000 -> ceiling 800. Prompt "hello" estimates 2 tokens.
        // used 698 + est(100+2)=800 -> allowed exactly at ceiling.
        val atCeiling = router(listOf(m), mapOf("p1" to quota("p1", used = 698)))
            .route(request(), CancellationToken())
        assertTrue(atCeiling is RoutingOutcome.Selected)

        // used 699 + 102 = 801 > 800 -> reserve protected.
        val over = router(listOf(m), mapOf("p1" to quota("p1", used = 699)))
            .route(request(), CancellationToken())
        assertEquals(RejectReason.RESERVE_PROTECTED, rejected(over, "p1"))
    }

    @Test
    fun noConsentRejectsCloudButLocalProviderNeedsNoConsent() {
        val cloud = manifest("cloud")
        val outcome = router(listOf(cloud), mapOf("cloud" to quota("cloud")))
            .route(request(consent = false), CancellationToken())
        assertEquals(RejectReason.NO_CONSENT, rejected(outcome, "cloud"))

        val local = manifest("local", kind = ProviderKind.LOCAL)
        val localOutcome = router(listOf(local), mapOf("local" to quota("local")))
            .route(request(consent = false), CancellationToken())
        assertTrue(localOutcome is RoutingOutcome.Selected)
    }

    @Test
    fun unsupportedLanguageAndCapabilityRejected() {
        val m = manifest("p1")
        val lang = router(listOf(m), mapOf("p1" to quota("p1")))
            .route(request(language = "fr-FR"), CancellationToken())
        assertEquals(RejectReason.UNSUPPORTED_LANGUAGE, rejected(lang, "p1"))

        val ttsOnly = manifest("p1", capabilities = setOf(Capability.TTS))
        val cap = router(listOf(ttsOnly), mapOf("p1" to quota("p1")))
            .route(request(), CancellationToken())
        assertEquals(RejectReason.NO_CAPABILITY, rejected(cap, "p1"))
    }

    @Test
    fun baseLanguageMatchesManifest() {
        val m = manifest("p1", languages = setOf("en"))
        val outcome = router(listOf(m), mapOf("p1" to quota("p1")))
            .route(request(language = "en-US"), CancellationToken())
        assertTrue(outcome is RoutingOutcome.Selected)
    }

    @Test
    fun paidAccessHasNoFallbackPath() {
        val paid = manifest("paid", paid = true)
        val outcome = router(listOf(paid), mapOf("paid" to quota("paid")))
            .route(request(), CancellationToken())
        assertEquals(RejectReason.PAID_ACCESS_REQUIRED, rejected(outcome, "paid"))
    }

    @Test
    fun openCircuitRejectedUntilCooldownExpires() {
        var clock = now
        val breaker = CircuitBreaker("p1", { clock }, failureThreshold = 3, cooldownMillis = 60_000)
        breaker.recordFailure(); breaker.recordFailure(); breaker.recordFailure()
        val m = manifest("p1")
        val r = ProviderRouter(listOf(m), { quota("p1") }, { breaker.health() }) { clock }
        assertEquals(RejectReason.CIRCUIT_OPEN, rejected(r.route(request(), CancellationToken()), "p1"))

        clock += 61_000
        assertTrue(r.route(request(deadline = clock + 30_000), CancellationToken()) is RoutingOutcome.Selected)
    }

    @Test
    fun deadlineAndCancellationRejected() {
        val m = manifest("p1")
        val r = router(listOf(m), mapOf("p1" to quota("p1")))
        val past = r.route(request(deadline = now - 1), CancellationToken())
        assertEquals(RejectReason.DEADLINE_EXCEEDED, rejected(past, "p1"))

        val token = CancellationToken().also { it.cancel() }
        val cancelled = r.route(request(), token)
        assertEquals(RejectReason.CANCELLED, rejected(cancelled, "p1"))
    }

    @Test
    fun rankingIsDeterministicByRemainingFractionThenId() {
        val a = manifest("a-provider")
        val b = manifest("b-provider")
        // b has more remaining -> wins despite id order.
        val outcome = router(
            listOf(a, b),
            mapOf("a-provider" to quota("a-provider", used = 500), "b-provider" to quota("b-provider", used = 10)),
        ).route(request(), CancellationToken())
        assertEquals("b-provider", (outcome as RoutingOutcome.Selected).manifest.providerId)

        // Equal remaining -> lexicographically first id wins, repeatably.
        val quotas = mapOf("a-provider" to quota("a-provider", used = 10), "b-provider" to quota("b-provider", used = 10))
        repeat(3) {
            val o = router(listOf(b, a), quotas).route(request(), CancellationToken())
            assertEquals("a-provider", (o as RoutingOutcome.Selected).manifest.providerId)
        }
    }

    @Test
    fun pcGatewayDelegatesQuotaToPcButRouterStillEnforcesConsent() {
        val gw = manifest("pc-gateway", kind = ProviderKind.PC_GATEWAY, quotaAuthority = QuotaAuthority.PC_GATEWAY)
        val noQuota = router(listOf(gw), mapOf("pc-gateway" to null))
        assertTrue(noQuota.route(request(), CancellationToken()) is RoutingOutcome.Selected)

        val noConsent = noQuota.route(request(consent = false), CancellationToken())
        assertEquals(RejectReason.NO_CONSENT, rejected(noConsent, "pc-gateway"))
    }

    @Test
    fun ledgerRefusesUsageAgainstUnknownQuota() {
        val ledger = QuotaLedger()
        try {
            ledger.recordUsage("p1", "chat", "m1", "2026-12", 5)
            fail("expected refusal with no snapshot")
        } catch (expected: IllegalStateException) {
            // expected
        }
        ledger.record(quota("p1", used = 100))
        ledger.recordUsage("p1", "chat", "m1", "2026-12", 23)
        assertEquals(123L, ledger.snapshot("p1", "chat", "m1", "2026-12")!!.usedTokens)
    }

    @Test
    fun executorRecordsUsageAndBreakerOutcomes() {
        val ledger = QuotaLedger().also { it.record(quota("p1", used = 0)) }
        val breaker = CircuitBreaker("p1", { now })
        val provider = object : ChatProvider {
            override val manifest = manifest("p1")
            override fun complete(request: ChatRequest, token: CancellationToken): ChatResponse =
                ChatResponse("hi", "p1", "m1", TokenUsage(10, 5))
        }
        val executor = RoutedChatExecutor(
            router = router(listOf(provider.manifest), mapOf("p1" to ledger.snapshot("p1", "chat", "m1", "2026-12"))),
            providers = mapOf("p1" to provider),
            ledger = ledger,
            breakers = mapOf("p1" to breaker),
            quotaPeriod = "2026-12",
        )
        val response = executor.execute(request(), CancellationToken())
        assertEquals("hi", response.content)
        assertEquals(15L, ledger.snapshot("p1", "chat", "m1", "2026-12")!!.usedTokens)
        assertEquals(HealthState.HEALTHY, breaker.health().state)
    }

    @Test
    fun executorFailureTripsBreakerAndSurfacesTypedError() {
        val breaker = CircuitBreaker("p1", { now }, failureThreshold = 1)
        val provider = object : ChatProvider {
            override val manifest = manifest("p1")
            override fun complete(request: ChatRequest, token: CancellationToken): ChatResponse =
                throw ProviderException(ProviderFailure.RATE_LIMITED, "429")
        }
        val executor = RoutedChatExecutor(
            router = router(listOf(provider.manifest), mapOf("p1" to quota("p1"))),
            providers = mapOf("p1" to provider),
            ledger = null,
            breakers = mapOf("p1" to breaker),
            quotaPeriod = "2026-12",
        )
        try {
            executor.execute(request(), CancellationToken())
            fail("expected ProviderException")
        } catch (expected: ProviderException) {
            assertEquals(ProviderFailure.RATE_LIMITED, expected.failure)
        }
        assertEquals(HealthState.CIRCUIT_OPEN, breaker.health().state)
    }
}
