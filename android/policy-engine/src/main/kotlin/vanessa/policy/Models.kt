package vanessa.policy

import vanessa.domain.Idempotency
import vanessa.domain.Platform
import vanessa.domain.Publisher
import vanessa.domain.RiskClass

/** Tool manifest (VAN-POL-001 section 3). */
data class ToolManifest(
    val tool_id: String,
    val version: String,
    val publisher: Publisher,
    val platforms: List<Platform>,
    val risk_class: RiskClass,
    val required_scopes: List<String> = emptyList(),
    val data_classes: List<String> = emptyList(),
    val input_schema: Map<String, Any?> = emptyMap(),
    val output_schema: Map<String, Any?>? = null,
    val network_destinations: List<String>? = null,
    val idempotency: Idempotency? = null,
    val timeout: Int? = null,
    val resource_limits: Map<String, Any?>? = null,
    val cancellation: String? = null,
    val verification: String? = null,
    val credential_mode: String? = null,
) {
    init {
        require(tool_id.isNotEmpty()) { "tool_id required" }
        require(Regex("""\d+\.\d+\.\d+""").matches(version)) { "version must be semantic" }
        require(platforms.isNotEmpty()) { "platforms required" }
    }
}

data class ActionContext(
    val tool_id: String,
    val tool_version: String,
    val arguments: Map<String, Any?> = emptyMap(),
    val target_resource: String? = null,
    val destination: String? = null,
    val amount: Double? = null,
    val involves_secrets: Boolean = false,
    val involves_secure_screen: Boolean = false,
    val destructive: Boolean = false,
    val external_effect: Boolean = false,
    val financial: Boolean = false,
    val modifies_policy: Boolean = false,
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
