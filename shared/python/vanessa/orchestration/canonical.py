"""Wire-level canonical digests shared with pc/agent-core/canonical.go."""
from __future__ import annotations

import hashlib


TRANSFER_CANONICAL_VERSION = "vanessa.transfer.v1"
TRANSFER_TOOL_ID = "file.transfer"
TRANSFER_TOOL_VERSION = "1.0.0"


def transfer_digest(source: str, destination: str, size: int,
                    sha256_hex: str, expires_at: str) -> str:
    """Return the exact digest expected by the Go PC worker.

    Field order and the unit-separator byte are protocol. Do not normalise any
    field here: callers must pass the exact values shown in the approval UI.
    """
    parts = (
        TRANSFER_CANONICAL_VERSION,
        TRANSFER_TOOL_ID,
        TRANSFER_TOOL_VERSION,
        source,
        destination,
        str(size),
        sha256_hex,
        expires_at,
    )
    return hashlib.sha256("\x1f".join(parts).encode("utf-8")).hexdigest()
