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
        val canonical = mapOf(
            "policy_version" to POLICY_VERSION,
            "tool_id" to manifest.tool_id,
            "tool_version" to manifest.version,
            "required_scopes" to manifest.required_scopes.sorted(),
            "arguments" to action.arguments,
            "target" to action.target_resource,
            "destination" to action.destination,
            "amount" to action.amount,
        )
        val serialized = CanonicalJson.serialize(canonical)
        val digest = MessageDigest.getInstance("SHA-256").digest(serialized.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    // ---------------------------------------------------------- internals

    private fun contextualRisk(manifest: ToolManifest, action: ActionContext): RiskClass {
        var risk = manifest.risk_class
        if (action.financial || action.destructive) risk = maxOf(risk, RiskClass.R3)
        if (action.external_effect || action.involves_secrets || action.involves_secure_screen) risk = maxOf(risk, RiskClass.R2)
        return risk
    }

    private fun hardDeny(manifest: ToolManifest, action: ActionContext): String? {
        val argsBlob = action.arguments.entries.joinToString(",").lowercase()
        val target = (action.target_resource ?: "").lowercase()
        if (action.involves_secrets || SECRET_MARKERS.any { it in argsBlob || it in target }) {
            return "Hard deny: password/OTP/authentication-secret handling"
        }
        if (action.involves_secure_screen) {
            return "Hard deny: secure-screen / authentication-boundary bypass"
        }
        if (action.modifies_policy || manifest.tool_id in POLICY_TOOL_IDS) {
            return "Hard deny: model/tool/plugin cannot change policy or grants"
        }
        if (manifest.tool_id.startsWith("system.") && action.destructive) {
            return "Hard deny: unbounded destructive/system-modifying instruction"
        }
        return null
    }

    private fun toolEnabledAndTrusted(manifest: ToolManifest): Boolean {
        val disabled = scopes.userPolicy["disabled_tools"] as? List<*> ?: emptyList<Any>()
        return manifest.tool_id !in disabled
    }

    private fun withinGrant(manifest: ToolManifest, action: ActionContext): Boolean {
        val granted = scopes.toolScopes[manifest.tool_id].orEmpty()
        val grantedPerms = granted.map { it.substringBefore(':') }.toSet()
        if (!manifest.required_scopes.toSet().isSubsetOf(grantedPerms)) return false
        for (scope in granted) {
            if (':' in scope && action.target_resource != null) {
                val root = scope.substringAfter(':')
                if (!pathWithin(action.target_resource, root)) return false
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
        /** Wire policy version bound into every approval digest (VAN-POL-001). */
        const val POLICY_VERSION = "1.0"

        /**
         * True iff [path] lies inside [root], matching the Python reference
         * (`PolicyEngine._path_within`) semantics exactly.
         *
         * Python builds `PurePosixPath` for both inputs (collapsing duplicate
         * separators, dropping `.` components, preserving absoluteness), rejects
         * any `..` component in the path, tries a case-sensitive `relative_to`,
         * and only then falls back to a case-insensitive prefix comparison.
         *
         * Consequences preserved here:
         * - an empty or `.` root never contains an absolute path;
         * - an absolute path is never inside a relative root (and vice versa);
         * - sibling-prefix attacks fail (`/a/bc` is not inside `/a/b`);
         * - matching is case-insensitive only via the fallback, same result set.
         *
         * The PC worker remains the final authority for physical-path
         * resolution (symlinks, junctions, real filesystem case rules).
         */
        fun pathWithin(path: String, root: String): Boolean {
            val p = normalize(path)
            val r = normalize(root)
            if (".." in p.parts) return false
            if (isRelativeTo(p, r)) return true
            // Python fallback: case-insensitive prefix on normalized as_posix strings.
            val base = r.asPosix.lowercase().trimEnd('/')
            val pp = p.asPosix.lowercase()
            return pp == base || pp.startsWith("$base/")
        }

        /** Mirror of `PurePosixPath` normalization relevant to containment. */
        internal data class NormalizedPath(val absolute: Boolean, val parts: List<String>) {
            val asPosix: String
                get() = when {
                    absolute -> "/" + parts.joinToString("/")
                    parts.isEmpty() -> "."
                    else -> parts.joinToString("/")
                }
        }

        internal fun normalize(path: String): NormalizedPath {
            val posix = path.replace('\\', '/')
            return NormalizedPath(
                absolute = posix.startsWith("/"),
                parts = posix.split('/').filter { it.isNotEmpty() && it != "." },
            )
        }

        /** Mirror of `pp.relative_to(rr)`: same absoluteness and exact part prefix. */
        private fun isRelativeTo(p: NormalizedPath, r: NormalizedPath): Boolean {
            if (p.absolute != r.absolute) return false
            if (p.parts.size < r.parts.size) return false
            return p.parts.subList(0, r.parts.size) == r.parts
        }

        private fun Set<String>.isSubsetOf(other: Set<String>) = other.containsAll(this)
    }
}
