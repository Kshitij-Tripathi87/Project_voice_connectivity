package vanessa.policy

import vanessa.domain.Idempotency
import vanessa.domain.Platform
import vanessa.domain.Publisher
import vanessa.domain.RiskClass

/** Tool manifest (VAN-POL-001 section 3). */
data class ToolManifest(
    val toolId: String,
    val version: String,
    val publisher: Publisher,
    val platforms: List<Platform>,
    val riskClass: RiskClass,
    val requiredScopes: List<String> = emptyList(),
    val dataClasses: List<String> = emptyList(),
    val idempotency: Idempotency? = null,
) {
    init {
        require(toolId.isNotEmpty()) { "tool_id required" }
        require(Regex("""\d+\.\d+\.\d+""").matches(version)) { "version must be semantic" }
        require(platforms.isNotEmpty()) { "platforms required" }
    }
}

/** One concrete tool invocation proposed for evaluation. */
data class ActionContext(
    val toolId: String,
    val toolVersion: String,
    val arguments: Map<String, Any?> = emptyMap(),
    val targetResource: String? = null,
    val destination: String? = null,
    val amount: Double? = null,
    // Contextual risk signals; policy may raise the manifest default, never lower.
    val involvesSecrets: Boolean = false,
    val involvesSecureScreen: Boolean = false,
    val destructive: Boolean = false,
    val financial: Boolean = false,
    val modifiesPolicy: Boolean = false,
)

/** Currently granted scopes and user autonomy policy. */
data class ScopeSet(
    val toolScopes: Map<String, List<String>> = emptyMap(),
    val userPolicy: Map<String, Any?> = emptyMap(),
)

enum class Decision { ALLOW, DENY, APPROVAL_REQUIRED }

data class PolicyDecision(
    val decision: Decision,
    val riskClass: RiskClass,
    val denialReason: String? = null,
    val approvalDigest: String? = null,
) {
    val executableNow: Boolean get() = decision == Decision.ALLOW
}
