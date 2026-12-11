"""Shared helpers for the flagship end-to-end driver (Python side of the phone).

Mirrors the Go canonical transfer digest byte-for-byte:
    "vanessa.transfer.v1" 0x1F tool_id 0x1F tool_version 0x1F source 0x1F
    destination 0x1F size 0x1F sha256 0x1F expires_at
"""
from __future__ import annotations

import hashlib
import json
import subprocess
import uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
BINARY = REPO / "pc" / "agent-core" / "bin" / "flagship.exe"

SELF = "11111111-2222-4333-8444-555555555555"       # phone
PC_ID = "66666666-7777-4888-8999-000000000000"      # PC


def transfer_digest(source: str, destination: str, size: int,
                    sha256_hex: str, expires_at: str) -> str:
    parts = ["vanessa.transfer.v1", "file.transfer", "1.0.0",
             source, destination, str(size), sha256_hex, expires_at]
    canonical = "\x1f".join(parts)
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def rfc3339(dt: datetime) -> str:
    return dt.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def make_envelope(read_root: str, write_root: str | None = None,
                  expires_in: timedelta = timedelta(hours=1),
                  target: str = PC_ID) -> dict:
    now = datetime.now(timezone.utc)
    scopes = {"filesystem.read": [read_root.replace("\\", "/")]}
    if write_root:
        scopes["filesystem.write"] = [write_root.replace("\\", "/")]
    return {
        "protocol_version": "1.0.0",
        "message_id": str(uuid.uuid4()),
        "task_id": str(uuid.uuid4()),
        "task_revision": 1,
        "idempotency_key": str(uuid.uuid4()),
        "issued_at": rfc3339(now),
        "expires_at": rfc3339(now + expires_in),
        "issuer_device_id": SELF,
        "target_device_id": target,
        "allowed_tools": ["filesystem.search", "filesystem.read", "file.transfer"],
        "scopes": scopes,
        "limits": {"max_runtime_seconds": 300, "max_output_bytes": 1048576},
        "disconnect_policy": "continue_pre_authorized_bounded_steps",
        "approval_refs": [],
        "verification_plan_ref": "vp-1",
        "payload_ref": "payload-1",
    }


class PCProcess:
    """Drives the Go flagship harness over stdio, one JSON line per request."""

    def __init__(self, ledger_dir: Path, self_id: str = PC_ID):
        self.proc = subprocess.Popen(
            [str(BINARY), "-ledger", str(ledger_dir), "-self", self_id],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            text=True, encoding="utf-8",
        )

    def send(self, req: dict) -> dict:
        assert self.proc.stdin and self.proc.stdout
        self.proc.stdin.write(json.dumps(req) + "\n")
        self.proc.stdin.flush()
        line = self.proc.stdout.readline()
        if not line:
            raise RuntimeError("harness terminated")
        return json.loads(line)

    def close(self):
        if self.proc.stdin:
            self.proc.stdin.close()
        self.proc.wait(timeout=10)
