package vanessa.policy

import java.security.MessageDigest
import vanessa.domain.RiskClass

/** Inputs always hard-denied regardless of any user autonomy setting. */
private val SECRET_MARKERS = listOf(
    "password", "passwd", "pwd", "otp", "one-time", "credential",
    "auth_secret", "secret_key", "private_key",
)
private val POLICY_TOOL_IDS = setOf(
    "policy.modify", "policy.grant", "capability.mint", "permission.elevate",
)

/**
 * The single deterministic policy engine (ADR-004). Models, plugins and pages
 * can request operations; only this engine decides, and only the user approves.
 */
class PolicyEngine(private val scopes: ScopeSet) {

    fun evaluate(manifest: ToolManifest, action: ActionContext): PolicyDecision {
        val risk = contextualRisk(manifest, action)

        hardDeny(manifest, action)?.let {
            return PolicyDecision(Decision.DENY, risk, denialReason = it)
        }
        if (!toolEnabledAndTrusted(manifest)) {
            return PolicyDecision(Decision.DENY, risk, denialReason = "Tool not trusted or disabled")
        }
        if (!withinGrant(manifest, action)) {
            return PolicyDecision(Decision.DENY, risk, denialReason = "Outside task/user grant or scopes")
        }
        if (approvalRequired(risk)) {
            return PolicyDecision(
                Decision.APPROVAL_REQUIRED, risk,
                approvalDigest = approvalDigest(manifest, action),
            )
        }
        return PolicyDecision(Decision.ALLOW, risk)
    }

    /** H(canonical_action || target || tool_id || tool_version || scopes || policy_version). */
    fun approvalDigest(manifest: ToolManifest, action: ActionContext): String {
        val canonical = buildString {
            append("policy_version="); append("1.0"); append('\u0000')
            append("tool_id="); append(manifest.toolId); append('\u0000')
            append("tool_version="); append(manifest.version); append('\u0000')
            append("required_scopes="); append(manifest.requiredScopes.sorted()); append('\u0000')
            append("arguments="); append(action.arguments.entries.sortedBy { it.key }); append('\u0000')
            append("target="); append(action.targetResource ?: ""); append('\u0000')
            append("destination="); append(action.destination ?: ""); append('\u0000')
            append("amount="); append(action.amount ?: ""); append('\u0000')
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    // ---------------------------------------------------------- internals

    private fun contextualRisk(manifest: ToolManifest, action: ActionContext): RiskClass {
        var risk = manifest.riskClass
        if (action.financial || action.destructive) risk = maxOf(risk, RiskClass.R3)
        if (action.involvesSecrets || action.involvesSecureScreen) risk = maxOf(risk, RiskClass.R2)
        return risk
    }

    private fun hardDeny(manifest: ToolManifest, action: ActionContext): String? {
        val argsBlob = action.arguments.entries.joinToString(",").lowercase()
        val target = (action.targetResource ?: "").lowercase()
        if (action.involvesSecrets || SECRET_MARKERS.any { it in argsBlob || it in target }) {
            return "Hard deny: password/OTP/authentication-secret handling"
        }
        if (action.involvesSecureScreen) {
            return "Hard deny: secure-screen / authentication-boundary bypass"
        }
        if (action.modifiesPolicy || manifest.toolId in POLICY_TOOL_IDS) {
            return "Hard deny: model/tool/plugin cannot change policy or grants"
        }
        if (manifest.toolId.startsWith("system.") && action.destructive) {
            return "Hard deny: unbounded destructive/system-modifying instruction"
        }
        return null
    }

    private fun toolEnabledAndTrusted(manifest: ToolManifest): Boolean {
        val disabled = scopes.userPolicy["disabled_tools"] as? List<*> ?: emptyList<Any>()
        return manifest.toolId !in disabled
    }

    private fun withinGrant(manifest: ToolManifest, action: ActionContext): Boolean {
        val granted = scopes.toolScopes[manifest.toolId].orEmpty()
        val grantedPerms = granted.map { it.substringBefore(':') }.toSet()
        if (!manifest.requiredScopes.toSet().isSubsetOf(grantedPerms)) return false
        for (scope in granted) {
            if (':' in scope && action.targetResource != null) {
                val root = scope.substringAfter(':')
                if (!pathWithin(action.targetResource, root)) return false
            }
        }
        return true
    }

    private fun approvalRequired(risk: RiskClass): Boolean = when {
        risk.level >= RiskClass.R2.level -> true
        risk == RiskClass.R1 -> scopes.userPolicy["auto_approve_R1"] != true
        else -> false
    }

    companion object {
        /** True iff path lies inside root; rejects '..' traversal. */
        fun pathWithin(path: String, root: String): Boolean {
            val p = normalize(path)
            val r = normalize(root).trimEnd('/')
            if (p.split('/').contains("..")) return false
            return p == r || p.startsWith("$r/")
        }

        private fun normalize(path: String): String =
            path.replace('\\', '/').trimEnd('/').lowercase()

        private fun Set<String>.isSubsetOf(other: Set<String>) = other.containsAll(this)
    }
}
