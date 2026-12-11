"""Validate that our canonical fixtures conform to the shared JSON Schemas."""
import json
from pathlib import Path

import pytest
from jsonschema import Draft7Validator, FormatChecker

SCHEMA_DIR = Path(__file__).resolve().parents[1] / "shared" / "schemas"


def load(name):
    return json.loads((SCHEMA_DIR / name).read_text(encoding="utf-8"))


def validate(instance, schema):
    Draft7Validator(schema, format_checker=FormatChecker()).validate(instance)


def valid_manifest():
    return {
        "tool_id": "file.search",
        "version": "1.0.0",
        "publisher": "first-party",
        "platforms": ["windows"],
        "input_schema": {"type": "object", "properties": {"query": {"type": "string"}}},
        "risk_class": "R0",
        "required_scopes": ["files.read"],
        "data_classes": ["public"],
        "idempotency": "true",
        "timeout": 30,
        "resource_limits": {"max_runtime_seconds": 300, "max_output_bytes": 1048576},
        "cancellation": "safe",
    }


def test_tool_manifest_schema_accepts_valid():
    validate(valid_manifest(), load("tool_manifest.schema.json"))


def test_tool_manifest_schema_rejects_bad_risk():
    m = valid_manifest()
    m["risk_class"] = "R9"
    with pytest.raises(Exception):
        validate(m, load("tool_manifest.schema.json"))


def test_tool_manifest_schema_rejects_missing_fields():
    m = valid_manifest()
    del m["tool_id"]
    with pytest.raises(Exception):
        validate(m, load("tool_manifest.schema.json"))


def valid_task_envelope():
    return {
        "protocol_version": "1.0.0",
        "message_id": "3f2a9d1e-1111-4222-8333-444455556666",
        "task_id": "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
        "task_revision": 3,
        "idempotency_key": "opaque-unique-value",
        "issued_at": "2026-12-10T10:00:00Z",
        "expires_at": "2026-12-10T11:00:00Z",
        "issuer_device_id": "11111111-2222-4333-8444-555555555555",
        "target_device_id": "66666666-7777-4888-8999-000000000000",
        "allowed_tools": ["filesystem.search", "filesystem.read"],
        "scopes": {"filesystem.read": ["/approved/presentation-folder"]},
        "limits": {"max_runtime_seconds": 300, "max_output_bytes": 1048576},
        "disconnect_policy": "continue_pre_authorized_bounded_steps",
        "approval_refs": [],
        "verification_plan_ref": "verification-plan-id",
        "payload_ref": "content-addressed-payload",
    }


def test_task_envelope_schema_accepts_valid():
    validate(valid_task_envelope(), load("task_envelope.schema.json"))


def test_task_envelope_schema_rejects_unknown_fields():
    env = valid_task_envelope()
    env["credential"] = "should-not-be-here"
    with pytest.raises(Exception):
        validate(env, load("task_envelope.schema.json"))


def test_task_envelope_schema_rejects_bad_version():
    env = valid_task_envelope()
    env["protocol_version"] = "2.0"
    with pytest.raises(Exception):
        validate(env, load("task_envelope.schema.json"))


def valid_result_envelope():
    return {
        "message_id": "3f2a9d1e-1111-4222-8333-444455556666",
        "task_id": "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
        "step_id": "cccccccc-dddd-4eee-8fff-111111111111",
        "state": "succeeded",
        "timestamp": "2026-12-10T10:05:00Z",
        "exit_class": "SUCCESS",
        "evidence_refs": [],
        "verification_verdict": "pass",
        "retryable": False,
    }


def test_result_envelope_schema_accepts_valid():
    validate(valid_result_envelope(), load("result_envelope.schema.json"))


def test_result_envelope_schema_rejects_unknown_state():
    r = valid_result_envelope()
    r["state"] = "definitely_won"
    with pytest.raises(Exception):
        validate(r, load("result_envelope.schema.json"))
