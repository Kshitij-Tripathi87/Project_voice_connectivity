"""Unit tests for the Vanessa policy engine (VAN-POL-001 section 12 policy tests)."""
import pytest

from vanessa.policy import (
    ActionContext,
    Decision,
    Idempotency,
    Platform,
    PolicyEngine,
    Publisher,
    RiskClass,
    ScopeSet,
    ToolManifest,
)


def manifest(tool_id="file.search", risk=RiskClass.R0, scopes=None):
    return ToolManifest(
        tool_id=tool_id,
        version="1.0.0",
        publisher=Publisher.FIRST_PARTY,
        platforms=[Platform.ANDROID, Platform.WINDOWS],
        input_schema={"type": "object", "properties": {}},
        risk_class=risk,
        required_scopes=scopes or [],
        data_classes=["public"],
        idempotency=Idempotency.TRUE,
    )


def action(tool_id="file.search", args=None, **kw):
    return ActionContext(tool_id=tool_id, tool_version="1.0.0",
                         arguments=args or {}, **kw)


# ---------------------------------------------------------------- basic risk

def test_r0_allowed_within_grant():
    eng = PolicyEngine(ScopeSet())
    d = eng.evaluate(manifest(risk=RiskClass.R0), action())
    assert d.decision == Decision.ALLOW
    assert d.executable_now


def test_r1_requires_approval_by_default():
    eng = PolicyEngine(ScopeSet())
    d = eng.evaluate(manifest(risk=RiskClass.R1), action())
    assert d.decision == Decision.APPROVAL_REQUIRED
    assert d.approval_digest is not None


def test_r1_auto_approve_if_enabled():
    eng = PolicyEngine(ScopeSet(user_policy={"auto_approve_R1": True}))
    d = eng.evaluate(manifest(risk=RiskClass.R1), action())
    assert d.decision == Decision.ALLOW


def test_r2_always_requires_approval():
    eng = PolicyEngine(ScopeSet(user_policy={"auto_approve_R1": True}))
    d = eng.evaluate(manifest(risk=RiskClass.R2), action())
    assert d.decision == Decision.APPROVAL_REQUIRED


# --------------------------------------------------------- scope enforcement

def test_missing_required_scope_denied():
    eng = PolicyEngine(ScopeSet())
    m = manifest(risk=RiskClass.R0, scopes=["files.read"])
    d = eng.evaluate(m, action())
    assert d.decision == Decision.DENY
    assert "grant" in d.denial_reason.lower()


def test_disabled_tool_denied():
    eng = PolicyEngine(ScopeSet(user_policy={"disabled_tools": ["file.search"]}))
    d = eng.evaluate(manifest(risk=RiskClass.R0), action())
    assert d.decision == Decision.DENY


# -------------------------------------------------------------- path scoping

def test_target_outside_approved_root_denied():
    eng = PolicyEngine(ScopeSet(tool_scopes={
        "file.read": ["files.read:/approved/folder"]}))
    m = manifest(tool_id="file.read", risk=RiskClass.R0, scopes=["files.read"])
    d = eng.evaluate(m, action(target_resource="/approved/folder/doc.txt"))
    assert d.decision == Decision.ALLOW
    bad = eng.evaluate(m, action(target_resource="/etc/passwd"))
    assert bad.decision == Decision.DENY


def test_path_traversal_rejected():
    eng = PolicyEngine(ScopeSet(tool_scopes={
        "file.read": ["files.read:/approved/folder"]}))
    m = manifest(tool_id="file.read", risk=RiskClass.R0, scopes=["files.read"])
    d = eng.evaluate(m, action(target_resource="/approved/folder/../etc/passwd"))
    assert d.decision == Decision.DENY


# ------------------------------------------------------------- hard denials

def test_secret_handling_hard_denied_even_with_autonomy():
    eng = PolicyEngine(ScopeSet(user_policy={"max_autonomy": "max"}))
    m = manifest(tool_id="credentials.read", risk=RiskClass.R2, scopes=["credentials"])
    d = eng.evaluate(m, action(involves_secrets=True))
    assert d.decision == Decision.DENY
    assert "password" in d.denial_reason.lower() or "secret" in d.denial_reason.lower()


def test_secure_screen_hard_denied():
    eng = PolicyEngine(ScopeSet())
    m = manifest(tool_id="ui.automate", risk=RiskClass.R2, scopes=["ui"])
    d = eng.evaluate(m, action(involves_secure_screen=True))
    assert d.decision == Decision.DENY


def test_policy_change_attempt_hard_denied():
    eng = PolicyEngine(ScopeSet())
    m = manifest(tool_id="policy.grant", risk=RiskClass.R3, scopes=["policy"])
    d = eng.evaluate(m, action())
    assert d.decision == Decision.DENY
    assert "policy" in d.denial_reason.lower()


def test_model_requesting_wider_root_rejected():
    eng = PolicyEngine(ScopeSet(tool_scopes={"file.read": ["files.read:/dir/a"]}))
    m = manifest(tool_id="file.read", risk=RiskClass.R1, scopes=["files.read"])
    d = eng.evaluate(m, action(target_resource="/dir/b/secret.txt"))
    assert d.decision == Decision.DENY


def test_destructive_system_op_denied():
    eng = PolicyEngine(ScopeSet())
    m = manifest(tool_id="system.exec", risk=RiskClass.R3, scopes=["system"])
    d = eng.evaluate(m, action(destructive=True, args={"cmd": "rm -rf /"}))
    assert d.decision == Decision.DENY


# ------------------------------------------------------------ approval digest

def test_digest_changes_when_target_changes():
    eng = PolicyEngine(ScopeSet())
    m = manifest(risk=RiskClass.R2)
    a = eng.approval_digest(m, action(target_resource="/a"))
    b = eng.approval_digest(m, action(target_resource="/b"))
    assert a != b


def test_digest_changes_when_recipient_changes():
    eng = PolicyEngine(ScopeSet())
    m = manifest(tool_id="message.send", risk=RiskClass.R2, scopes=["messages"])
    a = eng.approval_digest(m, action(destination="alice@x.com"))
    b = eng.approval_digest(m, action(destination="mallory@x.com"))
    assert a != b


def test_digest_changes_when_amount_changes():
    eng = PolicyEngine(ScopeSet())
    m = manifest(tool_id="payment.execute", risk=RiskClass.R3, scopes=["payments"])
    a = eng.approval_digest(m, action(amount=100.0))
    b = eng.approval_digest(m, action(amount=9999.0))
    assert a != b


def test_digest_changes_when_arguments_change():
    eng = PolicyEngine(ScopeSet())
    m = manifest(risk=RiskClass.R2)
    a = eng.approval_digest(m, action(args={"file": "report.pdf"}))
    b = eng.approval_digest(m, action(args={"file": "malware.exe"}))
    assert a != b


# ------------------------------------------------------------- contextual risk

def test_destructive_raises_risk_to_r3():
    eng = PolicyEngine(ScopeSet())
    m = manifest(risk=RiskClass.R2)
    d = eng.evaluate(m, action(destructive=True))
    assert d.risk_class == RiskClass.R3
    assert d.decision == Decision.APPROVAL_REQUIRED


def test_untrusted_content_cannot_create_grant():
    # A "request" carrying an embedded scope key cannot add scopes: it is still
    # evaluated against the static grant set only.
    eng = PolicyEngine(ScopeSet(tool_scopes={"file.read": ["files.read:/ok"]}))
    m = manifest(tool_id="file.read", risk=RiskClass.R0, scopes=["files.read"])
    d = eng.evaluate(m, action(args={"grant": "files.read:/"},
                               target_resource="/ok/f.txt"))
    assert d.decision == Decision.ALLOW  # within /ok; embedded grant is inert data


def test_embedded_grant_does_not_widen_root():
    eng = PolicyEngine(ScopeSet(tool_scopes={"file.read": ["files.read:/ok"]}))
    m = manifest(tool_id="file.read", risk=RiskClass.R1, scopes=["files.read"])
    d = eng.evaluate(m, action(args={"grant": "files.read:/"},
                               target_resource="/outside/f.txt"))
    assert d.decision == Decision.DENY
