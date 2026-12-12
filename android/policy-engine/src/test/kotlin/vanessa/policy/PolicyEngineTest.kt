package vanessa.policy

import vanessa.domain.Idempotency
import vanessa.domain.Platform
import vanessa.domain.Publisher
import vanessa.domain.RiskClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PolicyEngineTest {

    private fun manifest(
        toolId: String = "file.search",
        risk: RiskClass = RiskClass.R0,
        scopes: List<String> = emptyList(),
    ) = ToolManifest(
        tool_id = toolId,
        version = "1.0.0",
        publisher = Publisher.FIRST_PARTY,
        platforms = listOf(Platform.ANDROID, Platform.WINDOWS),
        risk_class = risk,
        required_scopes = scopes,
        data_classes = emptyList(),
        input_schema = emptyMap(),
        output_schema = null,
        network_destinations = null,
        idempotency = Idempotency.TRUE,
        timeout = null,
        resource_limits = null,
        cancellation = null,
        verification = null,
        credential_mode = null,
    )

    private fun action(
        toolId: String = "file.search",
        args: Map<String, Any?> = emptyMap(),
        target: String? = null,
        destination: String? = null,
        amount: Double? = null,
        involvesSecrets: Boolean = false,
        involvesSecureScreen: Boolean = false,
        destructive: Boolean = false,
        externalEffect: Boolean = false,
        financial: Boolean = false,
        modifiesPolicy: Boolean = false,
    ) = ActionContext(
        tool_id = toolId, tool_version = "1.0.0", arguments = args,
        target_resource = target, destination = destination, amount = amount,
        involves_secrets = involvesSecrets, involves_secure_screen = involvesSecureScreen,
        destructive = destructive, external_effect = externalEffect,
        financial = financial, modifies_policy = modifiesPolicy,
    )

    @Test
    fun r0AllowedWithinGrant() {
        val d = PolicyEngine(ScopeSet()).evaluate(manifest(), action())
        assertEquals(Decision.ALLOW, d.decision)
        assertTrue(d.executableNow)
    }

    @Test
    fun r1RequiresApprovalByDefault() {
        val d = PolicyEngine(ScopeSet()).evaluate(manifest(risk = RiskClass.R1), action())
        assertEquals(Decision.APPROVAL_REQUIRED, d.decision)
        assertNotNull(d.approvalDigest)
    }

    @Test
    fun r2AlwaysRequiresApproval() {
        val d = PolicyEngine(ScopeSet(userPolicy = mapOf("auto_approve_R1" to true)))
            .evaluate(manifest(risk = RiskClass.R2), action())
        assertEquals(Decision.APPROVAL_REQUIRED, d.decision)
    }

    @Test
    fun missingRequiredScopeDenied() {
        val d = PolicyEngine(ScopeSet()).evaluate(manifest(scopes = listOf("files.read")), action())
        assertEquals(Decision.DENY, d.decision)
    }

    @Test
    fun targetOutsideApprovedRootDenied() {
        val eng = PolicyEngine(ScopeSet(toolScopes = mapOf("file.read" to listOf("files.read:/approved/folder"))))
        val ok = eng.evaluate(manifest("file.read", RiskClass.R0, listOf("files.read")),
            action(target = "/approved/folder/doc.txt"))
        assertEquals(Decision.ALLOW, ok.decision)
        val bad = eng.evaluate(manifest("file.read", RiskClass.R0, listOf("files.read")),
            action(target = "/etc/passwd"))
        assertEquals(Decision.DENY, bad.decision)
    }

    @Test
    fun pathTraversalRejected() {
        assertTrue(!PolicyEngine.pathWithin("/approved/folder/../etc/passwd", "/approved/folder"))
        assertTrue(PolicyEngine.pathWithin("/approved/folder/sub/f.txt", "/approved/folder"))
    }

    @Test
    fun secretHandlingHardDeniedEvenWithAutonomy() {
        val d = PolicyEngine(ScopeSet(userPolicy = mapOf("max_autonomy" to "max")))
            .evaluate(manifest("credentials.read", RiskClass.R2, listOf("credentials")),
                action(involvesSecrets = true))
        assertEquals(Decision.DENY, d.decision)
    }

    @Test
    fun secureScreenHardDenied() {
        val d = PolicyEngine(ScopeSet())
            .evaluate(manifest("ui.automate", RiskClass.R2, listOf("ui")),
                action(involvesSecureScreen = true))
        assertEquals(Decision.DENY, d.decision)
    }

    @Test
    fun policyChangeAttemptHardDenied() {
        val d = PolicyEngine(ScopeSet())
            .evaluate(manifest("policy.grant", RiskClass.R3, listOf("policy")), action())
        assertEquals(Decision.DENY, d.decision)
    }

    @Test
    fun destructiveSystemOpDenied() {
        val d = PolicyEngine(ScopeSet())
            .evaluate(manifest("system.exec", RiskClass.R3, listOf("system")),
                action(destructive = true, args = mapOf("cmd" to "rm -rf /")))
        assertEquals(Decision.DENY, d.decision)
    }

    @Test
    fun digestChangesWhenTargetRecipientAmountArgsChange() {
        val eng = PolicyEngine(ScopeSet())
        val m = manifest(risk = RiskClass.R2)
        assertNotEquals(eng.approvalDigest(m, action(target = "/a")), eng.approvalDigest(m, action(target = "/b")))
        val m2 = manifest("message.send", RiskClass.R2, listOf("messages"))
        assertNotEquals(eng.approvalDigest(m2, action(destination = "alice@x.com")),
            eng.approvalDigest(m2, action(destination = "mallory@x.com")))
        val m3 = manifest("payment.execute", RiskClass.R3, listOf("payments"))
        assertNotEquals(eng.approvalDigest(m3, action(amount = 100.0)),
            eng.approvalDigest(m3, action(amount = 9999.0)))
        assertNotEquals(eng.approvalDigest(m, action(args = mapOf("file" to "report.pdf"))),
            eng.approvalDigest(m, action(args = mapOf("file" to "malware.exe"))))
    }

    @Test
    fun externalEffectRaisesRiskToR2() {
        val d = PolicyEngine(ScopeSet()).evaluate(manifest(risk = RiskClass.R0), action(externalEffect = true))
        assertEquals(RiskClass.R2, d.riskClass)
    }
}
