"""Domain types for the Vanessa policy engine (manifests, scopes, actions)."""
from __future__ import annotations

import enum
from typing import Any, Dict, List, Optional

from pydantic import BaseModel, Field, field_validator


class RiskClass(str, enum.Enum):
    R0 = "R0"
    R1 = "R1"
    R2 = "R2"
    R3 = "R3"

    @property
    def level(self) -> int:
        return {"R0": 0, "R1": 1, "R2": 2, "R3": 3}[self.value]


class Publisher(str, enum.Enum):
    FIRST_PARTY = "first-party"
    VERIFIED_THIRD_PARTY = "verified-third-party"
    COMMUNITY = "community"


class Platform(str, enum.Enum):
    ANDROID = "android"
    WINDOWS = "windows"
    LINUX = "linux"


class Idempotency(str, enum.Enum):
    TRUE = "true"
    FALSE = "false"
    CONDITIONAL = "conditional"


class ToolManifest(BaseModel):
    """A validated tool manifest (VAN-POL-001 section 3)."""

    tool_id: str
    version: str
    publisher: Publisher
    platforms: List[Platform]
    input_schema: Dict[str, Any]
    output_schema: Optional[Dict[str, Any]] = None
    risk_class: RiskClass
    required_scopes: List[str] = Field(default_factory=list)
    data_classes: List[str] = Field(default_factory=list)
    network_destinations: Optional[List[str]] = None
    idempotency: Optional[Idempotency] = None
    timeout: Optional[int] = Field(default=None, ge=1)
    resource_limits: Optional[Dict[str, Any]] = None
    cancellation: Optional[str] = None
    verification: Optional[str] = None
    credential_mode: Optional[str] = None

    @field_validator("version")
    @classmethod
    def _semver(cls, v: str) -> str:
        parts = v.split(".")
        if len(parts) != 3 or not all(p.isdigit() for p in parts):
            raise ValueError("version must be semantic (x.y.z)")
        return v

    @field_validator("tool_id")
    @classmethod
    def _tool_id_shape(cls, v: str) -> str:
        if not v or not all(c.isalnum() or c in "._-" for c in v):
            raise ValueError("tool_id must be non-empty alphanumeric/dot/dash/underscore")
        return v


class ActionContext(BaseModel):
    """One concrete tool invocation proposed for evaluation."""

    tool_id: str
    tool_version: str
    arguments: Dict[str, Any] = Field(default_factory=dict)
    target_resource: Optional[str] = None
    destination: Optional[str] = None
    amount: Optional[float] = None
    # Contextual risk signals; policy may raise the manifest default, never lower it.
    involves_secrets: bool = False
    involves_secure_screen: bool = False
    destructive: bool = False
    external_effect: bool = False
    financial: bool = False
    modifies_policy: bool = False


class ScopeSet(BaseModel):
    """Currently granted scopes and user-configurable autonomy policy."""

    tool_scopes: Dict[str, List[str]] = Field(default_factory=dict)
    user_policy: Dict[str, Any] = Field(default_factory=dict)
