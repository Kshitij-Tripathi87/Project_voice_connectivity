"""Typed, strict models for the phone-side orchestration boundary.

These models describe proposals and durable workflow state. A model may propose a
plan, but it cannot mint grants, approve an action, or dispatch a tool by itself.
"""
from __future__ import annotations

import hashlib
import json
import re
from datetime import datetime, timezone
from enum import Enum
from pathlib import Path
from typing import Any
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field, field_validator


class TaskState(str, Enum):
    PLANNED = "planned"
    SEARCH_DISPATCHING = "search_dispatching"
    CANDIDATES_READY = "candidates_ready"
    AWAITING_APPROVAL = "awaiting_approval"
    APPROVED = "approved"
    TRANSFER_DISPATCHING = "transfer_dispatching"
    SUCCEEDED = "succeeded"
    FAILED = "failed"
    BLOCKED = "blocked"
    EXPIRED = "expired"
    OUTCOME_UNKNOWN = "outcome_unknown"


TERMINAL_STATES = {
    TaskState.SUCCEEDED,
    TaskState.FAILED,
    TaskState.BLOCKED,
    TaskState.EXPIRED,
    TaskState.OUTCOME_UNKNOWN,
}


class FileSearchPlan(BaseModel):
    """A bounded search-and-transfer plan, never an executable command."""

    model_config = ConfigDict(extra="forbid", frozen=True)

    search_pattern: str = Field(min_length=1, max_length=255)
    read_root: str = Field(min_length=1, max_length=4096)
    write_root: str = Field(min_length=1, max_length=4096)
    target_device_id: str
    expires_in_seconds: int = Field(default=3600, ge=60, le=86400)
    max_runtime_seconds: int = Field(default=300, ge=1, le=3600)
    max_output_bytes: int = Field(default=1_048_576, ge=1024, le=16_777_216)

    @field_validator("search_pattern")
    @classmethod
    def safe_basename_glob(cls, value: str) -> str:
        if value in {".", ".."} or "/" in value or "\\" in value or "\x00" in value:
            raise ValueError("search_pattern must be a filename glob, not a path")
        return value

    @field_validator("target_device_id")
    @classmethod
    def target_is_uuid(cls, value: str) -> str:
        try:
            return str(UUID(value))
        except ValueError as exc:
            raise ValueError("target_device_id must be a UUID") from exc

    @field_validator("read_root", "write_root")
    @classmethod
    def roots_are_absolute(cls, value: str) -> str:
        if not Path(value).is_absolute():
            raise ValueError("file roots must be absolute paths")
        return value


class FileCandidate(BaseModel):
    """Candidate metadata returned by the PC worker and retained for selection."""

    model_config = ConfigDict(extra="forbid", frozen=True)

    candidate_id: str
    path: str
    name: str
    size: int = Field(ge=0)
    mod_time: str
    sha256: str = Field(pattern=r"^[a-f0-9]{64}$")

    @classmethod
    def from_worker(cls, raw: dict[str, Any]) -> "FileCandidate":
        required = {"path", "name", "size", "mod_time", "sha256"}
        if set(raw) != required:
            raise ValueError("worker candidate has missing or unknown fields")
        identity = {
            "path": raw["path"],
            "size": raw["size"],
            "mod_time": raw["mod_time"],
            "sha256": raw["sha256"],
        }
        encoded = json.dumps(identity, sort_keys=True, separators=(",", ":")).encode("utf-8")
        candidate_id = hashlib.sha256(encoded).hexdigest()
        return cls(candidate_id=candidate_id, **raw)


class ApprovalMethod(str, Enum):
    SECURE_UI = "secure_ui"
    SYSTEM_BIOMETRIC = "system_biometric"


class ApprovalProof(BaseModel):
    """Opaque evidence from a trusted UI/OS approval adapter.

    Do not construct this from model output or a voice transcript. The production
    Android adapter must verify the platform assertion before calling the
    orchestrator. Tests inject a test-only verifier.
    """

    model_config = ConfigDict(extra="forbid", frozen=True)

    method: ApprovalMethod
    assertion_id: str = Field(min_length=1, max_length=256)


class ApprovalChallenge(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True)

    challenge_id: str
    task_id: str
    candidate_id: str
    source: str
    destination: str
    size: int = Field(ge=0)
    sha256: str = Field(pattern=r"^[a-f0-9]{64}$")
    expires_at: str
    transfer_digest: str = Field(pattern=r"^[a-f0-9]{64}$")
    policy_digest: str = Field(pattern=r"^[a-f0-9]{64}$")


def utc_now() -> datetime:
    return datetime.now(timezone.utc)


def iso_utc(value: datetime) -> str:
    return value.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def canonical_json(value: Any) -> str:
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False)


def safe_destination_name(value: str) -> str:
    """Accept one filename only; never a relative or absolute path."""
    if not value or value in {".", ".."} or "\x00" in value:
        raise ValueError("destination name is invalid")
    if "/" in value or "\\" in value or re.match(r"^[A-Za-z]:", value):
        raise ValueError("destination must be a filename, not a path")
    if Path(value).name != value:
        raise ValueError("destination must be a filename, not a path")
    return value
