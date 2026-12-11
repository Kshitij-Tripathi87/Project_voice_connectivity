"""The deterministic policy engine (VAN-POL-001): evaluate, deny, or require approval.

The engine never trusts the caller: a model, plugin, or web page can only *request*
an operation. Approval is bound to a canonical-action digest; any change to the
digest inputs invalidates a prior approval.
"""
from __future__ import annotations

import hashlib
import json
from dataclasses import dataclass
from enum import Enum
from typing import Optional

from .manifest import ActionContext, RiskClass, ScopeSet, ToolManifest


class Decision(str, Enum):
    ALLOW = "ALLOW"
    DENY = "DENY"
    APPROVAL_REQUIRED = "APPROVAL_REQUIRED"


@dataclass(frozen=True)
class PolicyDecision:
    decision: Decision
    risk_class: RiskClass
    denial_reason: Optional[str] = None
    approval_digest: Optional[str] = None

    @property
    def executable_now(self) -> bool:
        return self.decision == Decision.ALLOW


# Inputs that are always hard-denied regardless of any user autonomy setting.
SECRET_MARKERS = ("password", "passwd", "pwd", "otp", "one-time", "credential",
                  "auth_secret", "secret_key", "private_key")
POLICY_TOOL_IDS = ("policy.modify", "policy.grant", "capability.mint", "permission.elevate")


class PolicyEngine:
    """One engine authorises every tool invocation (ADR-004)."""

    POLICY_VERSION = "1.0"

    def __init__(self, scopes: ScopeSet):
        self.scopes = scopes

    def evaluate(self, manifest: ToolManifest, action: ActionContext) -> PolicyDecision:
        risk = self._contextual_risk(manifest, action)

        denial = self._hard_deny(manifest, action)
        if denial:
            return PolicyDecision(Decision.DENY, risk, denial_reason=denial)

        if not self._tool_enabled_and_trusted(manifest):
            return PolicyDecision(Decision.DENY, risk, denial_reason="Tool not trusted or disabled")

        if not self._within_grant(manifest, action):
            return PolicyDecision(Decision.DENY, risk, denial_reason="Outside task/user grant or scopes")

        if self._approval_required(manifest, action, risk):
            return PolicyDecision(
                Decision.APPROVAL_REQUIRED, risk,
                approval_digest=self.approval_digest(manifest, action),
            )
        return PolicyDecision(Decision.ALLOW, risk)

    def approval_digest(self, manifest: ToolManifest, action: ActionContext) -> str:
        """H(canonical_action || target || tool_id || tool_version || scopes || policy_version).

        Expiry is bound at mint-time by the caller; this digest covers every field
        whose change must invalidate a standing approval.
        """
        canonical = {
            "policy_version": self.POLICY_VERSION,
            "tool_id": manifest.tool_id,
            "tool_version": manifest.version,
            "required_scopes": sorted(manifest.required_scopes),
            "arguments": action.arguments,
            "target": action.target_resource,
            "destination": action.destination,
            "amount": action.amount,
        }
        serialized = json.dumps(canonical, sort_keys=True, separators=(",", ":"))
        return hashlib.sha256(serialized.encode("utf-8")).hexdigest()

    # --------------------------------------------------------------- internals

    def _contextual_risk(self, manifest: ToolManifest, action: ActionContext) -> RiskClass:
        """Risk may only be raised by context, never lowered (section 5)."""
        risk = manifest.risk_class
        if action.financial or action.destructive:
            risk = max(risk, RiskClass.R3, key=lambda r: r.level)
        if action.external_effect or action.involves_secrets or action.involves_secure_screen:
            risk = max(risk, RiskClass.R2, key=lambda r: r.level)
        return risk

    def _hard_deny(self, manifest: ToolManifest, action: ActionContext) -> Optional[str]:
        args_blob = json.dumps(action.arguments, default=str).lower()
        target = (action.target_resource or "").lower()

        if action.involves_secrets or any(m in args_blob or m in target for m in SECRET_MARKERS):
            return "Hard deny: password/OTP/authentication-secret handling"
        if action.involves_secure_screen:
            return "Hard deny: secure-screen / authentication-boundary bypass"
        if action.modifies_policy or manifest.tool_id in POLICY_TOOL_IDS:
            return "Hard deny: model/tool/plugin cannot change policy or grants"
        if manifest.tool_id.startswith("system.") and action.destructive:
            return "Hard deny: unbounded destructive/system-modifying instruction"
        return None

    def _tool_enabled_and_trusted(self, manifest: ToolManifest) -> bool:
        disabled = self.scopes.user_policy.get("disabled_tools", [])
        return manifest.tool_id not in disabled

    def _within_grant(self, manifest: ToolManifest, action: ActionContext) -> bool:
        # Granted scopes may be plain ("files.read") or scoped ("files.read:/root").
        # Permission match compares only the permission portion.
        granted = set(self.scopes.tool_scopes.get(manifest.tool_id, []))
        granted_perms = {s.split(":", 1)[0] for s in granted}
        if not set(manifest.required_scopes).issubset(granted_perms):
            return False
        # If the action names a target resource and any scoped grant pins a root,
        # the target must lie within every pinned root present for this tool.
        for scope in granted:
            if ":" in scope:
                _perm, root = scope.split(":", 1)
                if action.target_resource and not self._path_within(action.target_resource, root):
                    return False
        return True

    @staticmethod
    def _path_within(path: str, root: str) -> bool:
        from pathlib import PurePosixPath
        p = path.replace("\\", "/")
        r = root.replace("\\", "/")
        pp = PurePosixPath(p)
        rr = PurePosixPath(r)
        if ".." in pp.parts:
            return False
        try:
            pp.relative_to(rr)
            return True
        except ValueError:
            base = rr.as_posix().lower().rstrip("/")
            return pp.as_posix().lower() == base or pp.as_posix().lower().startswith(base + "/")

    def _approval_required(self, manifest: ToolManifest, action: ActionContext,
                           risk: RiskClass) -> bool:
        if risk.level >= RiskClass.R2.level:
            return True  # Exact-action approval required (narrow R2 pre-auth deferred)
        if risk == RiskClass.R1:
            return not bool(self.scopes.user_policy.get("auto_approve_R1", False))
        return False

        serialized = json.dumps(canonical, sort_keys=True, separators=(",", ":"))
        return hashlib.sha256(serialized.encode("utf-8")).hexdigest()
