#!/usr/bin/env python3

import sys
import os
import json
from pathlib import Path

# Add the repository root to sys.path
root = Path(__file__).parent.parent
# vanessa package lives at shared/python/vanessa; add that parent so
# `import vanessa.policy` works the same way the existing tests do.
sys.path.insert(0, str(root / "shared" / "python"))

# Import after path fix
from vanessa.policy.engine import PolicyEngine
from vanessa.policy.manifest import ToolManifest, Publisher, Platform, ActionContext, ScopeSet, Idempotency, RiskClass
from vanessa.orchestration.canonical import transfer_digest

def generate_policy_digest_vectors():
    engine = PolicyEngine(scopes=ScopeSet())  # scopes not used for digest
    cases = []

    # Case 1: minimal
    manifest = ToolManifest(
        tool_id="file.search",
        version="1.0.0",
        publisher=Publisher.FIRST_PARTY,
        platforms=[Platform.ANDROID, Platform.WINDOWS],
        input_schema={"type": "object", "properties": {}},
        risk_class=RiskClass.R0,
        required_scopes=[],
        idempotency=Idempotency.TRUE,
    )
    action = ActionContext(
        tool_id="file.search",
        tool_version="1.0.0",
        arguments={},
    )
    cases.append({
        "manifest": manifest.model_dump(mode="json"),
        "action": action.model_dump(mode="json"),
        "expected_digest": engine.approval_digest(manifest, action),
    })

    # Case 2: with arguments and target and external_effect
    manifest2 = ToolManifest(
        tool_id="file.read",
        version="1.0.0",
        publisher=Publisher.FIRST_PARTY,
        platforms=[Platform.WINDOWS],
        input_schema={"type": "object", "properties": {}},
        risk_class=RiskClass.R1,
        required_scopes=["files.read"],
        idempotency=Idempotency.CONDITIONAL,
    )
    action2 = ActionContext(
        tool_id="file.read",
        tool_version="1.0.0",
        arguments={"pattern": "*.txt"},
        target_resource="/home/user/docs",
        external_effect=True,
    )
    cases.append({
        "manifest": manifest2.model_dump(mode="json"),
        "action": action2.model_dump(mode="json"),
        "expected_digest": engine.approval_digest(manifest2, action2),
    })

    # Case 3: with destination, amount, financial
    manifest3 = ToolManifest(
        tool_id="payment.execute",
        version="1.0.0",
        publisher=Publisher.VERIFIED_THIRD_PARTY,
        platforms=[Platform.ANDROID],
        input_schema={"type": "object", "properties": {}},
        risk_class=RiskClass.R3,
        required_scopes=["payments"],
        idempotency=Idempotency.FALSE,
    )
    action3 = ActionContext(
        tool_id="payment.execute",
        tool_version="1.0.0",
        arguments={"recipient": "alice@example.com"},
        destination="alice@example.com",
        amount=100.0,
        financial=True,
    )
    cases.append({
        "manifest": manifest3.model_dump(mode="json"),
        "action": action3.model_dump(mode="json"),
        "expected_digest": engine.approval_digest(manifest3, action3),
    })

    # Case 4: with all fields non‑default to test nesting and sorting
    manifest4 = ToolManifest(
        tool_id="test.all",
        version="2.3.4",
        publisher=Publisher.COMMUNITY,
        platforms=[Platform.LINUX],
        input_schema={"type": "object", "properties": {"a": {"type": "string"}}},
        risk_class=RiskClass.R2,
        required_scopes=["scope.a", "scope.c", "scope.b"],
        idempotency=Idempotency.TRUE,
    )
    action4 = ActionContext(
        tool_id="test.all",
        tool_version="2.3.4",
        arguments={
            "nested": {"z": 1, "a": 2, "list": [3,1,2]},
            "flag": True,
            "nullfield": None,
            "unicode": "café",
        },
        target_resource="/root/foo",
        destination="/root/bar",
        amount=123.456,
        involves_secrets=False,
        involves_secure_screen=False,
        destructive=False,
        external_effect=True,
        financial=False,
        modifies_policy=False,
    )
    cases.append({
        "manifest": manifest4.model_dump(mode="json"),
        "action": action4.model_dump(mode="json"),
        "expected_digest": engine.approval_digest(manifest4, action4),
    })

    return cases

def generate_transfer_digest_vectors():
    cases = []
    # Use values that exercise edge cases
    vectors = [
        {
            "source": "/home/user/docs/report.pdf",
            "destination": "/home/user/backup/report.pdf",
            "size": 12345,
            "sha256": "a"*64,
            "expires_at": "2025-01-01T00:00:00Z",
        },
        {
            "source": "/etc/passwd",
            "destination": "C:\\Users\\admin\\passwd.txt",
            "size": 0,
            "sha256": "b"*64,
            "expires_at": "2023-12-31T23:59:59Z",
        },
        {
            "source": "",
            "destination": "",
            "size": 999999999,
            "sha256": "c"*64,
            "expires_at": "2020-01-01T00:00:00Z",
        },
    ]
    for v in vectors:
        cases.append({
            "source": v["source"],
            "destination": v["destination"],
            "size": v["size"],
            "sha256": v["sha256"],
            "expires_at": v["expires_at"],
            "expected_digest": transfer_digest(
                source=v["source"],
                destination=v["destination"],
                size=v["size"],
                sha256_hex=v["sha256"],
                expires_at=v["expires_at"],
            ),
        })
    return cases

def generate_path_within_vectors():
    from vanessa.policy.engine import PolicyEngine

    test_pairs = [
        ("/a/b/c", "/a/b"),
        ("/a/b/c", "/a/b/"),
        ("/a/b/c", "/x"),
        ("/a/b/../c", "/a"),
        ("/a/b/../c", "/a/c"),
        ("C:\\Users\\name\\file.txt", "C:\\Users\\name"),
        ("C:\\Users\\name\\..\\Public", "C:\\Users"),
        ("/a//b", "/a/b"),
        ("/a/./b", "/a/b"),
        ("/HOME/user/docs", "/home/user"),  # case insensitive
        ("/home/user/DOCS/file.txt", "/home/user/docs"),
        ("/home/user/../etc/passwd", "/home"),
        ("/home/user/./file", "/home/user"),
        ("/", "/"),
        ("/tmp", "/"),
    ]
    cases = []
    for path, root in test_pairs:
        expected = PolicyEngine._path_within(path, root)
        cases.append({
            "path": path,
            "root": root,
            "expected": expected,
        })
    return cases

def main():
    out_dir = root / "shared" / "test-vectors"
    out_dir.mkdir(parents=True, exist_ok=True)

    policy_digest = generate_policy_digest_vectors()
    with open(out_dir / "policy-digest.json", "w") as f:
        json.dump(policy_digest, f, indent=2)

    transfer_digest_vec = generate_transfer_digest_vectors()
    with open(out_dir / "transfer-digest.json", "w") as f:
        json.dump(transfer_digest_vec, f, indent=2)

    path_within_vec = generate_path_within_vectors()
    with open(out_dir / "path-within.json", "w") as f:
        json.dump(path_within_vec, f, indent=2)

    print("Vectors generated successfully.")

if __name__ == "__main__":
    main()
